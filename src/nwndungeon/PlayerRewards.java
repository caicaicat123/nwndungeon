package nwndungeon;

import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

/** Durable item entitlements. An interrupted inventory transaction is held for review, never replayed. */
public final class PlayerRewards {
    private final NWNDungeon plugin;
    private final File pending, completed;
    private final Map<UUID, Job> jobs = new LinkedHashMap<>();
    private final Map<UUID, LinkedHashSet<UUID>> byPlayer = new HashMap<>();
    private final Set<String> notified = new HashSet<>();
    private final Set<UUID> deliveryQueue = new LinkedHashSet<>();
    private boolean healthy = true;
    private int retryCursor;
    private static final int MAX_PENDING_RECORDS=10000;
    // Count files until their archive move succeeds, including settled files whose move failed.
    private int pendingRecords;
    private final Map<UUID,String> reservations = new HashMap<>();
    private static final class Job {
        final UUID id; final File file; final YamlConfiguration yaml;
        String revision;
        Job(UUID id, File file, YamlConfiguration yaml, String revision) {
            this.id=id; this.file=file; this.yaml=yaml; this.revision=revision;
        }
        void save() { revision=SafeYaml.saveVersioned(file,yaml,revision); }
    }

    public PlayerRewards(NWNDungeon plugin) {
        this.plugin=plugin;
        File root=new File(plugin.getDataFolder(),"personal-rewards");
        pending=new File(root,"pending"); completed=new File(root,"completed");
        try {
            if(pending.exists()&&!pending.isDirectory())throw new IllegalStateException("Pending reward path is not a directory");
            File[] files=pending.listFiles((d,n)->n.endsWith(".yml"));
            if(pending.exists()&&files==null)throw new IllegalStateException("Cannot list pending reward records");
            if(files!=null){
                pendingRecords=files.length;
                if(files.length>MAX_PENDING_RECORDS)throw new IllegalStateException("Too many pending reward records; operator review required");
                for(File file:files){
                    UUID id=UUID.fromString(file.getName().substring(0,file.getName().length()-4));
                    if(new File(completed,id+".yml").exists())throw new IllegalStateException("Conflicting pending/completed reward record: "+id);
                    Job job=read(id,file);boolean changed=false;
                    for(String key:job.yaml.getConfigurationSection("players").getKeys(false)){
                        if(job.yaml.getString("players."+key+".state").equals("delivering")){
                            job.yaml.set("players."+key+".state","review");changed=true;
                        }
                    }
                    if(changed)job.save(); remember(job); archiveIfComplete(job);
                }
            }
        }catch(RuntimeException e){storageFailure(e);}
    }

    public boolean healthy(){return healthy;}

    /** Capacity gates only new personal runs/grants; existing entitlements must keep draining. */
    public boolean canAcceptNew(){return healthy&&pendingRecords+reservations.size()<MAX_PENDING_RECORDS;}

    /** Main thread only. Unfinished runs reserve capacity in memory, without inventing earned items. */
    public boolean reserve(UUID runId,String dungeon){
        if(!healthy)return false;
        String held=reservations.get(runId);
        if(held!=null)return held.equalsIgnoreCase(dungeon);
        if(!canAcceptNew()||jobs.containsKey(runId)||new File(pending,runId+".yml").exists()
                ||new File(completed,runId+".yml").exists())return false;
        reservations.put(runId,dungeon);return true;
    }

    public void releaseReservation(UUID runId){if(runId!=null)reservations.remove(runId);}
    public void clearReservations(){reservations.clear();}

    private Job read(UUID id,File file){
        SafeYaml.Read source=SafeYaml.readVersioned(file);
        YamlConfiguration y=source.yaml();ConfigurationSection players=y.getConfigurationSection("players");
        if(y.getInt("schema-version")!=1||!id.toString().equals(y.getString("run-id"))||players==null||players.getKeys(false).isEmpty())throw new SafeYaml.Problem("Invalid personal reward record: "+file.getName());
        for(String key:players.getKeys(false)){
            UUID.fromString(key);String state=y.getString("players."+key+".state","");
            if(!Set.of("pending","delivering","delivered","review").contains(state))throw new SafeYaml.Problem("Unknown reward state: "+state);
            items(y,"players."+key+".items");
        }
        return new Job(id,file,y,source.revision());
    }

    private static List<ItemStack> items(YamlConfiguration y,String key){
        List<?> raw=y.getList(key);if(raw==null)throw new SafeYaml.Problem("Missing personal reward item list");
        List<ItemStack> result=new ArrayList<>();
        for(Object value:raw){
            if(!(value instanceof ItemStack item)||item.getType().isAir()||item.getAmount()<1||item.getAmount()>item.getMaxStackSize())throw new SafeYaml.Problem("Invalid personal reward item");
            result.add(item.clone());
        }return result;
    }

    private void remember(Job job){
        jobs.put(job.id,job);
        for(String key:job.yaml.getConfigurationSection("players").getKeys(false)){
            if(!job.yaml.getString("players."+key+".state").equals("delivered"))byPlayer.computeIfAbsent(UUID.fromString(key),ignored->new LinkedHashSet<>()).add(job.id);
        }
    }

    private void storageFailure(RuntimeException error){
        healthy=false;plugin.getLogger().severe("个人物品奖励存储不可用，停止自动发放并保留记录："+error.getMessage());
    }

    /** Persist every participant's roll before changing any inventory; duplicate run IDs never reroll. */
    public boolean award(UUID runId,String dungeon,Collection<UUID> recipients,List<LootEntry> pool){
        return award(runId,dungeon,recipients,pool,null);
    }

    public boolean award(UUID runId,String dungeon,Collection<UUID> recipients,List<LootEntry> pool,LootSnapshot settings){
        if(!healthy)return false;
        try{
            LinkedHashSet<String> keys=new LinkedHashSet<>();recipients.stream().distinct().sorted().forEach(id->keys.add(id.toString()));
            if(keys.isEmpty()){releaseReservation(runId);return true;}
            File archived=new File(completed,runId+".yml"),file=new File(pending,runId+".yml");
            Job job;
            if(archived.exists())job=read(runId,archived);
            else if(jobs.containsKey(runId))job=jobs.get(runId);
            else if(file.exists()){job=read(runId,file);remember(job);}
            else{
                String held=reservations.get(runId);
                if(held!=null&&!held.equalsIgnoreCase(dungeon))throw new SafeYaml.Problem("Reward reservation reused for another dungeon");
                if(held==null&&!canAcceptNew()){
                    plugin.getLogger().warning("个人奖励待发记录已达上限，拒绝新增结算并保留全部已有奖励。请先处理积压。");
                    return false;
                }
                YamlConfiguration y=new YamlConfiguration();y.set("schema-version",1);y.set("run-id",runId.toString());y.set("dungeon",dungeon);
                Random random=new Random();
                for(String key:keys){
                    List<ItemStack> roll=LootRoller.independent(random,pool,dungeon,plugin,settings);
                    y.set("players."+key+".items",roll);y.set("players."+key+".state",roll.isEmpty()?"delivered":"pending");
                }
                job=new Job(runId,file,y,SafeYaml.MISSING);job.save();pendingRecords++;releaseReservation(runId);remember(job);
            }
            if(!dungeon.equalsIgnoreCase(job.yaml.getString("dungeon",""))||!keys.equals(job.yaml.getConfigurationSection("players").getKeys(false)))throw new SafeYaml.Problem("Personal reward run ID reused with different recipients");
            releaseReservation(runId);
            if(job.file.equals(archived))return true;
            boolean attempted=false;
            for(String key:keys){
                if(!"pending".equals(job.yaml.getString("players."+key+".state")))continue;
                Player player=Bukkit.getPlayer(UUID.fromString(key));
                if(player==null||!player.isOnline()||player.isDead())continue;
                if(!attempted){
                    attempted=true;deliverJob(job,player);
                    if("delivered".equals(job.yaml.getString("players."+key+".state"))&&byPlayer.containsKey(player.getUniqueId()))deliveryQueue.add(player.getUniqueId());
                }else deliveryQueue.add(player.getUniqueId());
            }
            archiveIfComplete(job);return true;
        }catch(RuntimeException e){storageFailure(e);return false;}
    }

    /** Retry one pending record for this player; no inventory change occurs if the whole roll will not fit. */
    public void deliver(Player player){
        if(deliverPending(player)&&byPlayer.containsKey(player.getUniqueId()))deliveryQueue.add(player.getUniqueId());
    }

    private boolean deliverPending(Player player){
        if(!healthy||!player.isOnline()||player.isDead())return false;
        Set<UUID> ids=byPlayer.get(player.getUniqueId());if(ids==null)return false;
        // Copy only the bounded batch; copying the entire backlog makes every retry scale with it.
        List<UUID> batch=new ArrayList<>(Math.min(8,ids.size()));
        Iterator<UUID> cursor=ids.iterator();
        while(cursor.hasNext()&&batch.size()<8)batch.add(cursor.next());
        for(UUID id:batch){
            // Rotate inspected records so a backlog of review entries cannot starve later pending grants.
            ids.remove(id);ids.add(id);Job job=jobs.get(id);if(job==null)continue;
            String state=job.yaml.getString("players."+player.getUniqueId()+".state");
            if("review".equals(state)){notifyOnce(job,player,"§e有一笔物品奖励的交付状态待管理员核对，已保留记录且不会自动重复发放。");continue;}
            if("pending".equals(state)){deliverJob(job,player);return "delivered".equals(job.yaml.getString("players."+player.getUniqueId()+".state"));}
        }
        return false;
    }

    /** One queued player attempt per tick; a blocked/full inventory waits for login or periodic retry. */
    public void pumpDeliveries(){
        if(!healthy||deliveryQueue.isEmpty())return;
        Iterator<UUID> cursor=deliveryQueue.iterator();UUID id=cursor.next();cursor.remove();
        Player player=Bukkit.getPlayer(id);if(player!=null)deliver(player);
    }

    public void retryOnline(){
        if(!healthy||byPlayer.isEmpty())return;List<? extends Player> online=Bukkit.getOnlinePlayers().stream().filter(p->byPlayer.containsKey(p.getUniqueId())).toList();
        if(!online.isEmpty())deliver(online.get(Math.floorMod(retryCursor++,online.size())));
    }

    private void notifyOnce(Job job,Player player,String message){
        if(notified.add(job.id+":"+player.getUniqueId()+":"+message))player.sendMessage("§5[副本]§r "+message);
    }

    private static ItemStack[] plannedInventory(Player player,List<ItemStack> rewards){
        ItemStack[] inventory=player.getInventory().getStorageContents();
        for(int i=0;i<inventory.length;i++)if(inventory[i]!=null)inventory[i]=inventory[i].clone();
        int inventoryLimit=player.getInventory().getMaxStackSize();
        for(ItemStack reward:rewards){
            int remaining=reward.getAmount(),limit=Math.min(inventoryLimit,reward.getMaxStackSize());
            for(ItemStack held:inventory)if(held!=null&&held.isSimilar(reward)&&held.getAmount()<limit){int add=Math.min(remaining,limit-held.getAmount());held.setAmount(held.getAmount()+add);remaining-=add;if(remaining==0)break;}
            for(int i=0;i<inventory.length&&remaining>0;i++)if(inventory[i]==null||inventory[i].getType().isAir()){ItemStack stack=reward.clone();int add=Math.min(remaining,limit);stack.setAmount(add);inventory[i]=stack;remaining-=add;}
            if(remaining>0)return null;
        }return inventory;
    }

    private void deliverJob(Job job,Player player){
        if(!healthy||!player.isOnline()||player.isDead())return;String key="players."+player.getUniqueId();
        if(!"pending".equals(job.yaml.getString(key+".state")))return;
        try{
            List<ItemStack> rewards=items(job.yaml,key+".items");ItemStack[] planned=plannedInventory(player,rewards);
            if(planned==null){notifyOnce(job,player,"§e个人奖励已保存，请清出背包空间后等待补发；不会丢在地上。");return;}
            job.yaml.set(key+".state","delivering");job.save();
            try{
                player.getInventory().setStorageContents(planned);player.saveData();
                job.yaml.set(key+".state","delivered");job.save();
            }catch(RuntimeException e){
                job.yaml.set(key+".state","review");try{job.save();}catch(RuntimeException persist){e.addSuppressed(persist);}
                storageFailure(e);return;
            }
            Set<UUID> ids=byPlayer.get(player.getUniqueId());if(ids!=null){ids.remove(job.id);if(ids.isEmpty())byPlayer.remove(player.getUniqueId());}
            player.sendMessage("§5[副本]§r §a本次个人通关物品已发到背包。");archiveIfComplete(job);
        }catch(RuntimeException e){storageFailure(e);}
    }

    private void archiveIfComplete(Job job){
        if(!job.yaml.getConfigurationSection("players").getKeys(false).stream().allMatch(k->"delivered".equals(job.yaml.getString("players."+k+".state"))))return;
        jobs.remove(job.id);for(Set<UUID> ids:byPlayer.values())ids.remove(job.id);byPlayer.entrySet().removeIf(e->e.getValue().isEmpty());
        try{
            Files.createDirectories(completed.toPath());File archive=new File(completed,job.id+".yml");
            if(job.file.equals(archive)||!job.file.exists())return;
            try{Files.move(job.file.toPath(),archive.toPath(),StandardCopyOption.ATOMIC_MOVE);}catch(AtomicMoveNotSupportedException e){Files.move(job.file.toPath(),archive.toPath());}
            pendingRecords--;
        }catch(Exception e){plugin.getLogger().warning("已发个人奖励记录未能归档，保留原文件以避免重复发放："+e.getMessage());}
    }
}
